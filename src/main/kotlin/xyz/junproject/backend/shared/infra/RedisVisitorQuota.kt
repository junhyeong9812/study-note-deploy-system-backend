package xyz.junproject.backend.shared.infra

import org.springframework.data.redis.core.StringRedisTemplate
import xyz.junproject.backend.chat.usecase.VisitorQuotaPort
import xyz.junproject.backend.chat.usecase.VisitorQuotaResult
import java.time.Clock
import java.time.Duration
import java.time.ZoneId
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 방문자 한도의 계수 — Redis 의 원자 증가(INCR)로 센다(명세 불변식 2~7). 키 · 해시 · TTL · 날짜의 꼴은 TESTING-visitor-escalation.md 가 정본.
 * - 키: `claude-visitor:<서울의 날짜>:address:<HMAC-SHA256(hashKey, 주소) 의 16진수>` · `claude-visitor:<날짜>:total` — 주소 글자는 키에 넣지 않는다. TTL 이틀.
 * - 한 주소를 먼저 올리고, 한 주소의 한도를 넘었으면 전체에 닿지 않는다. 넘친 증가는 되돌리지 않는다(거절로 끝난다).
 * - 닫는 경우(저장소에 닿지 않는다): [hashKey] 가 null → `COUNTER_UNAVAILABLE` · 한도가 0 이하 → `TOTAL_LIMIT`/`PER_ADDRESS_LIMIT`.
 * - 저장소의 어떤 예외도 던지지 않고 `COUNTER_UNAVAILABLE`(예외의 글은 남기지 않는다 — 키에 해시가 들어 있다).
 * 두 자리(blue/green)가 같은 Redis 의 같은 키를 쓴다 — 앱 메모리에 계수를 두지 않는다.
 */
class RedisVisitorQuota(
    private val redis: StringRedisTemplate,
    val totalPerDay: Int,
    val perAddressPerDay: Int,
    private val hashKey: ByteArray?,
    private val clock: Clock,
) : VisitorQuotaPort {
    override fun tryUse(visitorAddress: String): VisitorQuotaResult {
        val key = hashKey ?: return VisitorQuotaResult.COUNTER_UNAVAILABLE
        if (totalPerDay <= 0) return VisitorQuotaResult.TOTAL_LIMIT
        if (perAddressPerDay <= 0) return VisitorQuotaResult.PER_ADDRESS_LIMIT
        return try {
            val date = clock.instant().atZone(SEOUL).toLocalDate().toString()   // yyyy-MM-dd · 하루의 경계는 서울 자정
            val addressCount = increment("$KEY_PREFIX$date:address:${HexFormat.of().formatHex(hmac(key, visitorAddress))}")
                ?: return VisitorQuotaResult.COUNTER_UNAVAILABLE
            if (addressCount > perAddressPerDay) return VisitorQuotaResult.PER_ADDRESS_LIMIT
            val totalCount = increment("$KEY_PREFIX$date:total") ?: return VisitorQuotaResult.COUNTER_UNAVAILABLE
            if (totalCount > totalPerDay) VisitorQuotaResult.TOTAL_LIMIT else VisitorQuotaResult.ALLOWED
        } catch (_: Exception) {
            VisitorQuotaResult.COUNTER_UNAVAILABLE
        }
    }

    /**
     * INCR 뒤 EXPIRE 이틀 — 원자는 INCR 하나. EXPIRE 가 던지면 이 요청은 `counter_unavailable` 로 닫히고 INCR 로 센 것은 남는다(되돌리지 않는다).
     * EXPIRE 가 실패한 키는 TTL 없이 남을 수 있으나 키 이름에 날짜(서울)가 있어 다음 날의 계수에 닿지 않는다.
     */
    private fun increment(redisKey: String): Long? {
        val count = redis.opsForValue().increment(redisKey) ?: return null
        redis.expire(redisKey, TIME_TO_LIVE)
        return count
    }

    companion object {
        private const val KEY_PREFIX = "claude-visitor:"
        private val TIME_TO_LIVE: Duration = Duration.ofDays(2)
        private val SEOUL: ZoneId = ZoneId.of("Asia/Seoul")
        private const val HASH_KEY_LABEL = "visitor-quota-v1"

        /** 기존 비밀값(`CLAUDE_RUNNER_SECRET`)에서 주소 해시의 열쇠를 가른다 — HMAC-SHA256(비밀값, "visitor-quota-v1"). 비었으면 null(계수가 닫힌다) */
        fun deriveHashKey(secret: String?): ByteArray? =
            if (secret.isNullOrBlank()) null else hmac(secret.toByteArray(Charsets.UTF_8), HASH_KEY_LABEL)

        private fun hmac(key: ByteArray, text: String): ByteArray =
            Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(text.toByteArray(Charsets.UTF_8)) }
    }
}
