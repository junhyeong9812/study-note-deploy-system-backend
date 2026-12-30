package xyz.junproject.backend.study.usecase

import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.RedisScript
import xyz.junproject.backend.quiz.opinion.InMemoryRedis
import java.time.Duration

/** 하루 한도의 규칙을 흉내 낸 Redis 에 — 스크립트 자체와 겹친 요청은 실제 Redis 의 `GradingQuotaEngineTest` 가 본다 */
class RedisGradingQuotaTest : GradingQuotaContract() {
    private val memory = InMemoryRedis()
    override val redis: StringRedisTemplate = memory.redis
    override fun timeToLiveOf(key: String): Duration? = memory.timeToLive[key]

    @Test
    fun `Redis 를 쓸 수 없으면 장애이고 돌려주기는 던지지 않는다`() {
        val down = mockk<StringRedisTemplate>()
        every { down.execute(any<RedisScript<Any>>(), any<List<String>>(), *anyVararg()) } throws RedisConnectionFailureException("down")
        assertEquals(QuotaUse.Unavailable, grading(down).use(owner()))
        assertDoesNotThrow { grading(down).giveBack(QuotaUse.Granted(listOf("study-grading:2026-12-08:account:1"))) }
    }
}
