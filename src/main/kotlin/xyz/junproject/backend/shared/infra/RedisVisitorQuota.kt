package xyz.junproject.backend.shared.infra

import org.springframework.data.redis.core.StringRedisTemplate
import xyz.junproject.backend.chat.usecase.VisitorQuotaPort
import xyz.junproject.backend.chat.usecase.VisitorQuotaResult
import java.time.Clock

/**
 * 방문자 한도의 계수 — Redis 의 원자 증가(INCR)로 센다(명세 불변식 2~7). 키 · 해시 · TTL · 날짜의 꼴은 TESTING-visitor-escalation.md 가 정본.
 * [hashKey]: 주소의 해시(HMAC-SHA256)의 열쇠 — [deriveHashKey] 로 기존 비밀값에서 갈라 쓴다. null 이면 닫는다.
 * [totalPerDay] · [perAddressPerDay]: 0 이하면 닫는다.
 * 뼈대 — 구현은 구현 워커가 쓴다(지금은 늘 닫는다)
 */
class RedisVisitorQuota(
    private val redis: StringRedisTemplate,
    val totalPerDay: Int,
    val perAddressPerDay: Int,
    private val hashKey: ByteArray?,
    private val clock: Clock,
) : VisitorQuotaPort {
    override fun tryUse(visitorAddress: String): VisitorQuotaResult = VisitorQuotaResult.COUNTER_UNAVAILABLE

    companion object {
        /** 기존 비밀값(`CLAUDE_RUNNER_SECRET`)에서 주소 해시의 열쇠를 가른다 — 비었으면 null. 뼈대(늘 null) */
        fun deriveHashKey(secret: String?): ByteArray? = null
    }
}
