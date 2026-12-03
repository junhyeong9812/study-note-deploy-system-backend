package xyz.junproject.backend.shared.infra

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.redis.core.StringRedisTemplate
import xyz.junproject.backend.chat.usecase.VisitorQuotaPort
import java.time.Clock

/**
 * 방문자 한도의 계수를 만드는 한 곳 — `CLAUDE_VISITOR_DAILY_TOTAL` · `CLAUDE_VISITOR_DAILY_PER_ADDRESS`(코드의 기본 0 = 끔) ·
 * 해시의 열쇠는 `CLAUDE_RUNNER_SECRET` 에서 가른다(없으면 닫는다).
 */
@Configuration
class VisitorQuotaConfiguration {
    private val logger = LoggerFactory.getLogger(VisitorQuotaConfiguration::class.java)

    @Bean
    fun visitorQuotaPort(
        redis: StringRedisTemplate,
        @Value("\${CLAUDE_VISITOR_DAILY_TOTAL:0}") totalPerDay: Int,
        @Value("\${CLAUDE_VISITOR_DAILY_PER_ADDRESS:0}") perAddressPerDay: Int,
        @Value("\${CLAUDE_RUNNER_SECRET:}") runnerSecret: String,
    ): VisitorQuotaPort {
        val hashKey = RedisVisitorQuota.deriveHashKey(runnerSecret)
        // 켜졌는지와 한도의 수만 — 비밀값 · 열쇠는 싣지 않는다
        val on = totalPerDay > 0 && perAddressPerDay > 0 && hashKey != null
        logger.info(if (on) "visitor escalation quota: on (total=$totalPerDay per_address=$perAddressPerDay)" else "visitor escalation quota: off")
        return RedisVisitorQuota(redis, totalPerDay, perAddressPerDay, hashKey, Clock.systemUTC())
    }
}
