package xyz.junproject.backend.study.usecase

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.quiz.MutableClock
import xyz.junproject.backend.quiz.opinion.InMemoryRedis
import java.time.Duration
import java.time.Instant

/**
 * 채점 제안의 방문자 한도(명세 "조각 3b 의 계약 — 고침 1"의 12) — 방문자 · 한국 날짜 하루 60 · Redis 의 계수(채팅 넘김의 방문자 한도와 같은 꼴 · 따로 센다).
 * 키는 날짜와 방문자 번호를 담고 TTL 이 있다(키의 글자는 정하지 않는다). 계수가 실패하면 닫는다.
 */
class RedisGradingQuotaTest {
    private val redis = InMemoryRedis()
    private val clock = MutableClock(Instant.parse("2026-12-08T14:30:00Z"))      // 한국 12-08 23:30

    @Test
    fun `방문자마다 한국 날짜 하루 60 번까지 받고 61 번째는 닫으며 다음 한국 날짜에 다시 받는다`() {
        val quota = RedisGradingQuota(redis.redis, clock)
        assertEquals(60, RedisGradingQuota.DAILY_LIMIT)
        repeat(60) { assertTrue(quota.tryUse(7L), "${it + 1} 번째를 닫았다") }
        assertFalse(quota.tryUse(7L), "61 번째를 받았다")
        assertTrue(quota.tryUse(8L), "다른 방문자까지 닫았다")
        clock.advance(Duration.ofMinutes(40))                                  // 한국 12-09 00:10 · UTC 로는 같은 날
        assertTrue(quota.tryUse(7L), "다음 한국 날짜에 받지 않는다")
        assertTrue(redis.timeToLive.isNotEmpty(), "계수 키에 TTL 이 없다")
        assertFalse(redis.values.keys.any { it.startsWith("claude-visitor:") }, "채팅 넘김의 방문자 한도 키를 썼다")
    }

    @Test
    fun `계수가 실패하면 닫는다`() {
        val failing = io.mockk.mockk<org.springframework.data.redis.core.StringRedisTemplate>(relaxed = true)
        io.mockk.every { failing.opsForValue() } throws org.springframework.data.redis.RedisConnectionFailureException("down")
        assertFalse(RedisGradingQuota(failing, clock).tryUse(7L))
    }

    // ── 고침 4 의 4: 만료 설정의 실패는 장애가 아니다 ──────

    /** INCR 은 [count] 를 돌려주고 EXPIRE 는 어느 꼴로 불러도 예외인 Redis — 부른 EXPIRE 의 수를 센다 */
    private fun expireFailing(count: Long): Pair<org.springframework.data.redis.core.StringRedisTemplate, java.util.concurrent.atomic.AtomicInteger> {
        val template = io.mockk.mockk<org.springframework.data.redis.core.StringRedisTemplate>(relaxed = true)
        val values = io.mockk.mockk<org.springframework.data.redis.core.ValueOperations<String, String>>(relaxed = true)
        val expires = java.util.concurrent.atomic.AtomicInteger()
        io.mockk.every { template.opsForValue() } returns values
        io.mockk.every { values.increment(any<String>()) } returns count
        io.mockk.every { values.increment(any<String>(), any<Long>()) } returns count
        io.mockk.every { template.expire(any<String>(), any<Duration>()) } answers { expires.incrementAndGet(); throw org.springframework.data.redis.RedisConnectionFailureException("expire down") }
        io.mockk.every { template.expire(any<String>(), any<Long>(), any<java.util.concurrent.TimeUnit>()) } answers {
            expires.incrementAndGet(); throw org.springframework.data.redis.RedisConnectionFailureException("expire down")
        }
        return template to expires
    }

    @Test
    fun `INCR 이 성공하고 EXPIRE 가 실패하면 센 값으로 받거나 닫고 장애가 아니다`() {
        val (under, underExpires) = expireFailing(5L)
        assertEquals(GradingAccess.GRANTED, RedisGradingQuota(under, clock).use(7L), "EXPIRE 실패를 장애로 보았다")
        assertTrue(underExpires.get() >= 1, "준비: EXPIRE 를 부르지 않았다(실패를 만들지 못했다)")
        val (over, _) = expireFailing(61L)
        assertEquals(GradingAccess.REFUSED, RedisGradingQuota(over, clock).use(7L), "센 값이 한도를 넘었는데 거절이 아니다")
    }

    @Test
    fun `INCR 이 실패하면 장애다`() {
        val template = io.mockk.mockk<org.springframework.data.redis.core.StringRedisTemplate>(relaxed = true)
        val values = io.mockk.mockk<org.springframework.data.redis.core.ValueOperations<String, String>>(relaxed = true)
        io.mockk.every { template.opsForValue() } returns values
        io.mockk.every { values.increment(any<String>()) } throws org.springframework.data.redis.RedisConnectionFailureException("incr down")
        io.mockk.every { values.increment(any<String>(), any<Long>()) } throws org.springframework.data.redis.RedisConnectionFailureException("incr down")
        assertEquals(GradingAccess.UNAVAILABLE, RedisGradingQuota(template, clock).use(7L))
    }
}
