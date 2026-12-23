package xyz.junproject.backend.account.infra

import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import xyz.junproject.backend.account.domain.LoginStateMark
import xyz.junproject.backend.account.usecase.LoginGate
import xyz.junproject.backend.account.usecase.LoginStatePort
import xyz.junproject.backend.progress.domain.VisitorToken
import java.time.Clock
import java.time.Duration
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 로그인 흐름의 표시를 Redis 에 둔다 — `account-login-state:<state 의 SHA-256>` · `account-login-source:<익명 토큰의 SHA-256>`(값 = GitHub 숫자 id) ·
 * `account-login:<HMAC-SHA256(addressHashKey, 주소)>:<분>`. state · 토큰 · 주소의 원문은 두지 않는다.
 * [addressHashKey] 는 방문자 한도의 계수(RedisVisitorQuota)와 같은 열쇠다 — 없으면 그 계수처럼 닫는다(셀 수 없으므로 콜백을 받지 않는다).
 * 어떤 예외도 던지지 않고 [LoginGate.UNAVAILABLE] — 예외의 글은 남기지 않는다(키에 해시가 들어 있다)
 */
class LoginStateConsumption(private val redis: StringRedisTemplate, private val clock: Clock, private val addressHashKey: ByteArray?) : LoginStatePort {
    override fun admit(visitorAddress: String?): LoginGate = gate {
        val hashKey = addressHashKey ?: return LoginGate.UNAVAILABLE
        val key = "account-login:${visitorAddress?.let { hashOf(hashKey, it) } ?: UNKNOWN_ADDRESS}:${clock.instant().epochSecond / 60}"
        val count = redis.opsForValue().increment(key) ?: return LoginGate.UNAVAILABLE
        redis.expire(key, COUNTER_LIFETIME)
        count <= CALLBACKS_PER_MINUTE
    }

    override fun consumeState(state: String): LoginGate = gate {
        redis.opsForValue().setIfAbsent("account-login-state:${VisitorToken.hash(state)}", "1", LoginStateMark.LIFETIME) ?: return LoginGate.UNAVAILABLE
    }

    override fun claimSource(anonymousTokenHash: String, githubId: Long): LoginGate = gate {
        val claimed = redis.opsForValue().setIfAbsent(sourceKey(anonymousTokenHash), githubId.toString(), LoginStateMark.LIFETIME) ?: return LoginGate.UNAVAILABLE
        claimed || redis.opsForValue().get(sourceKey(anonymousTokenHash)) == githubId.toString()
    }

    override fun releaseSource(anonymousTokenHash: String, githubId: Long): Boolean = try {
        redis.execute(RELEASE_IF_OWN, listOf(sourceKey(anonymousTokenHash)), githubId.toString())
        true
    } catch (_: Exception) {
        false
    }

    private fun hashOf(hashKey: ByteArray, address: String): String =
        HexFormat.of().formatHex(Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(hashKey, "HmacSHA256")); doFinal(address.toByteArray(Charsets.UTF_8)) })

    private fun sourceKey(anonymousTokenHash: String) = "account-login-source:$anonymousTokenHash"

    private inline fun gate(passes: () -> Boolean): LoginGate = try {
        if (passes()) LoginGate.PASSED else LoginGate.REFUSED
    } catch (_: Exception) {
        LoginGate.UNAVAILABLE
    }

    private companion object {
        const val CALLBACKS_PER_MINUTE = 10
        const val UNKNOWN_ADDRESS = "unknown"
        val COUNTER_LIFETIME: Duration = Duration.ofMinutes(2)
        /** 읽기와 지우기를 한 번에 — 그 사이 다른 계정이 차지한 표시를 지우지 않게 */
        val RELEASE_IF_OWN = DefaultRedisScript("if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) end return 0", Long::class.javaObjectType)
    }
}
