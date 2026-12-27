package xyz.junproject.backend.gitrecord.infra

import org.springframework.data.redis.core.StringRedisTemplate
import xyz.junproject.backend.gitrecord.usecase.GitRecordCheckLimit
import xyz.junproject.backend.gitrecord.usecase.RequestGate
import java.time.Clock
import java.time.Duration

/** 계정마다 확인과 연결을 합쳐 시계의 1분에 [CHECKS_PER_MINUTE] 번 — `account-git-record:<계정 번호>:<분>`. 셀 수 없으면 닫는다 */
class RedisGitRecordCheckLimit(private val redis: StringRedisTemplate, private val clock: Clock) : GitRecordCheckLimit {
    override fun admit(accountId: Long): RequestGate = try {
        val key = "account-git-record:$accountId:${clock.instant().epochSecond / 60}"
        val count = redis.opsForValue().increment(key)
        redis.expire(key, COUNTER_LIFETIME)
        if (count == null) RequestGate.UNAVAILABLE else if (count <= CHECKS_PER_MINUTE) RequestGate.PASSED else RequestGate.REFUSED
    } catch (_: Exception) {
        RequestGate.UNAVAILABLE
    }

    private companion object {
        const val CHECKS_PER_MINUTE = 5
        val COUNTER_LIFETIME: Duration = Duration.ofMinutes(2)
    }
}
