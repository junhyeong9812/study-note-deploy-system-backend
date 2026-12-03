package xyz.junproject.backend.shared.infra

import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.redis.core.StringRedisTemplate
import xyz.junproject.backend.chat.usecase.VisitorQuotaPort
import java.time.Clock

/**
 * 방문자 한도의 계수를 만드는 한 곳 — `CLAUDE_VISITOR_DAILY_TOTAL` · `CLAUDE_VISITOR_DAILY_PER_ADDRESS`(코드의 기본 0 = 끔) ·
 * 해시의 열쇠는 `CLAUDE_RUNNER_SECRET` 에서 가른다. 뼈대 — 설정을 아직 읽지 않는다(늘 닫힌 계수)
 */
@Configuration
class VisitorQuotaConfiguration {
    @Bean
    fun visitorQuotaPort(
        redis: StringRedisTemplate,
        @Value("\${CLAUDE_VISITOR_DAILY_TOTAL:0}") totalPerDay: Int,
        @Value("\${CLAUDE_VISITOR_DAILY_PER_ADDRESS:0}") perAddressPerDay: Int,
        @Value("\${CLAUDE_RUNNER_SECRET:}") runnerSecret: String,
    ): VisitorQuotaPort = RedisVisitorQuota(redis, 0, 0, null, Clock.systemUTC())
}
