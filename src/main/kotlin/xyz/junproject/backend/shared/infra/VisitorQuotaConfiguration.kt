package xyz.junproject.backend.shared.infra

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.redis.core.StringRedisTemplate
import xyz.junproject.backend.chat.usecase.EscalatePort
import xyz.junproject.backend.chat.usecase.VisitorQuotaPort
import java.time.Clock

/**
 * 방문자 한도의 계수를 만드는 한 곳 — `CLAUDE_VISITOR_DAILY_TOTAL` · `CLAUDE_VISITOR_DAILY_PER_ADDRESS`(코드의 기본 0 = 끔) ·
 * 해시의 열쇠는 `CLAUDE_RUNNER_SECRET` 에서 가른다(없으면 닫는다).
 * 뜰 때 INFO 한 줄 — `on (total=N per_address=M)` 은 방문자가 실제로 넘어갈 수 있을 때만(두 한도 > 0 · 열쇠 있음 · 실행 자리의 자동 넘김),
 * 아니면 `off (limit_zero|no_secret|no_runner)` 의 차례로 먼저 걸리는 하나. [EscalatePort] 는 이 줄에만 쓴다(계수는 그대로).
 */
@Configuration
class VisitorQuotaConfiguration {
    private val logger = LoggerFactory.getLogger(VisitorQuotaConfiguration::class.java)

    @Bean
    fun visitorQuotaPort(
        redis: StringRedisTemplate,
        escalatePort: EscalatePort,
        @Value("\${CLAUDE_VISITOR_DAILY_TOTAL:0}") totalPerDay: Int,
        @Value("\${CLAUDE_VISITOR_DAILY_PER_ADDRESS:0}") perAddressPerDay: Int,
        @Value("\${CLAUDE_RUNNER_SECRET:}") runnerSecret: String,
    ): VisitorQuotaPort {
        val hashKey = RedisVisitorQuota.deriveHashKey(runnerSecret)
        // 켜졌는지(꺼졌으면 까닭 하나)와 한도의 수만 — 비밀값 · 열쇠 · 실행 자리의 주소는 싣지 않는다
        val offReason = when {
            totalPerDay <= 0 || perAddressPerDay <= 0 -> "limit_zero"
            hashKey == null -> "no_secret"
            !escalatePort.autoEscalation -> "no_runner"
            else -> null
        }
        logger.info(if (offReason == null) "visitor escalation quota: on (total=$totalPerDay per_address=$perAddressPerDay)" else "visitor escalation quota: off ($offReason)")
        return RedisVisitorQuota(redis, totalPerDay, perAddressPerDay, hashKey, Clock.systemUTC())
    }
}
